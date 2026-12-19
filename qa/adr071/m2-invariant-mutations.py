#!/usr/bin/env python3
"""ADR-071 M2: each rule of the finalized-message index removal (D4) must fail its tests when removed.

The shared runner (mutation_runner.py) first runs every test selection unmutated, then applies each edit, runs its
tests and restores the file. Only a failing-test result counts as KILLED; it exits nonzero unless every mutation is
killed. Run from the repository root:

    python3 -I qa/adr071/m2-invariant-mutations.py -PyanoVersion=... [other Gradle flags] > m2-invariant-mutations.log

The edit must match exactly once, so a refactoring that moves the rule makes the script fail loudly. Each mutation
puts back, in the smallest form, a write the ordered log made before D4 (a key per message, or a tip key per
block), or the seal's refusal of the removed settings. The recorded run is m2-invariant-mutations.log.
"""
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from mutation_runner import run  # noqa: E402

CORE = "framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/"
ORDERED_LOG = CORE + "OrderedLogStateMachine.java"
KERNEL = "framework/api/src/main/java/org/yanoproject/x/framework/api/appchain/transition/OrderedLogKernel.java"
SEAL = "tooling/devtools/src/main/java/org/yanoproject/x/devtools/AppChainSealResolver.java"
NOTHING = "        // Nothing to write: the per-block entry is the ordered log's whole authenticated state.\n"
BOUNDED = ":framework:core:test --tests *OrderedLogBoundedStateTest"
CLUSTER = ":framework:cardano:integrationTest --tests *OrderedLogEntryClusterIntegrationTest"

MUTATIONS = [
    ("I4", "the ordered log writes a key per message", ORDERED_LOG, NOTHING,
     "        context.messages().forEach(message -> writer.put(message.getMessageId(), new byte[] {1}));\n",
     BOUNDED),
    ("I4", "the ordered log writes a key per message (cluster, MPF counters)", ORDERED_LOG, NOTHING,
     "        context.messages().forEach(message -> writer.put(message.getMessageId(), new byte[] {1}));\n",
     CLUSTER),
    ("T10", "the ordered log writes the removed index's record per message", ORDERED_LOG, NOTHING,
     "        context.messages().forEach(message -> {\n"
     "            try {\n"
     "                var digest = java.security.MessageDigest.getInstance(\"SHA-256\");\n"
     "                digest.update(\"~yano/finalized-message/v1/\".getBytes());\n"
     "                writer.put(digest.digest(message.getMessageId()), new byte[] {1});\n"
     "            } catch (java.security.NoSuchAlgorithmException impossible) {\n"
     "                throw new IllegalStateException(impossible);\n"
     "            }\n"
     "        });\n",
     CLUSTER),
    ("T10", "the ordered log writes a tip key per block", ORDERED_LOG, NOTHING,
     "        writer.put(\"ordered-log/tip\".getBytes(), Long.toString(context.block().height()).getBytes());\n",
     BOUNDED),
    ("I4", "the ordered-log kernel writes a key per message", KERNEL,
     "TransitionDecision.approve(new TransitionPlan(List.of(), List.of(),",
     "TransitionDecision.approve(new TransitionPlan(List.of(StateMutation.put(context.messageId(), new byte[] {1})),"
     " List.of(),",
     ":framework:api:test --tests *TransitionKernelTest"),
    ("D4", "seal accepts the removed index settings", SEAL,
     "\"machines.asset-payments.receipts.retention\", \"machines.finalized-message-index.\");",
     "\"machines.asset-payments.receipts.retention\");",
     ":tooling:appchain-cli:test --tests *NodeLocalSettingsTest"),
]


if __name__ == "__main__":
    run(MUTATIONS)
