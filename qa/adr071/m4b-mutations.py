#!/usr/bin/env python3
"""ADR-071 M4b: each new outcome-record rule must fail its tests when it is broken (D2, D5, D10; T10, T22, T23).

Rules: the binding receipt cap and condition bound (T23), binding receipts and role command results as outcome
records (D2, T10), one drain per after-commit entry with no claim key (D5, D10, I13, T22), the governance proof
bundle and domain API reading the command result as the owning component's outcome record and binding it to the
activation command (D2), and dry-run reporting every binding receipt its block emitted (D2).

The shared runner (mutation_runner.py) first runs every test selection unmutated, then applies each edit, runs its
tests and restores the file. Only a failing-test result counts as KILLED; it exits nonzero unless every mutation is
killed. Run from the repository root:

    python3 -I qa/adr071/m4b-mutations.py -PyanoVersion=... [other Gradle flags] > qa/adr071/m4b-mutations.log

The edit must match exactly once, so a refactoring that moves the rule makes the script fail loudly.
The recorded run is m4b-mutations.log.
"""
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from mutation_runner import run  # noqa: E402

RECEIPT = "composition/contracts/src/main/java/org/yanoproject/x/composite/contracts/BindingReceiptV1.java"
WORKFLOW = "composition/runtime/src/main/java/org/yanoproject/x/composite/bindings/EventBindingWorkflow.java"
ROLES = "capabilities/role-workflow/src/main/java/org/yanoproject/x/roles"
APPROVALS = ROLES + "/GovernedRoleApprovalWorkflow.java"
REGISTRY = ROLES + "/DomainActorRegistryComponent.java"
BUNDLE = "sdk/client/src/main/java/org/yanoproject/x/client/AuthenticatedMapProofBundle.java"
DOMAIN_API = "state-machines/stdlib/src/main/java/org/yanoproject/x/stdlib/AuthenticatedMapDomainApi.java"
DRY_RUN = "tooling/devtools/src/main/java/org/yanoproject/x/devtools/BindingDryRun.java"

BINDINGS = ":composition:runtime:test --tests *EventBindingWorkflowTest"
COMPACTION = ":composition:runtime:test --tests *BindingReceiptCompactionTest"
DRAIN = ":composition:runtime:test --tests *AfterCommitDrainTest"
ASSEMBLY = ":state-machines:stdlib:test --tests *AuthenticatedMapCompositeAssemblyTest"
SDK_BUNDLE = ":sdk:client:test --tests *AuthenticatedMapProofBundleTest"
API = ":state-machines:stdlib:test --tests *AuthenticatedMapDomainApiTest"
DRY_RUN_TESTS = ":tooling:devtools:test --tests *BindingDryRunReceiptsTest"

MUTATIONS = [
    # T23: the receipt cap is the outcome body cap, and the condition bound keeps the worst failed step inside it
    ("M1", "receipt cap one byte above the outcome body cap", RECEIPT,
     "    public static final int MAX_BYTES = 16_384;", "    public static final int MAX_BYTES = 16_385;", BINDINGS),
    ("M2", "receipt cap left at 65,536", RECEIPT,
     "    public static final int MAX_BYTES = 16_384;", "    public static final int MAX_BYTES = 65_536;", BINDINGS),
    ("M3", "condition bound 119 (worst compacted failed step no longer fits)", RECEIPT,
     "    public static final int MAX_CONDITION_RECORDS = 100;",
     "    public static final int MAX_CONDITION_RECORDS = 119;", COMPACTION),
    # D2, T10: every final cascade emits its receipt as an outcome record
    ("M4", "binding receipt not emitted as an outcome record", WORKFLOW,
     "        execution.withOutcomeSource(BindingReceiptV1.OUTCOME_SOURCE).outcomes().emit(source.getMessageId(), "
     "encoded);\n", "", BINDINGS),
    ("M5", "binding receipt written to workflow state instead of emitted", WORKFLOW,
     "        execution.withOutcomeSource(BindingReceiptV1.OUTCOME_SOURCE).outcomes().emit(source.getMessageId(), "
     "encoded);", "        context.workflowState().put(source.getMessageId(), encoded);", BINDINGS),
    ("M6", "binding receipt emitted under the component source", WORKFLOW,
     "        execution.withOutcomeSource(BindingReceiptV1.OUTCOME_SOURCE).outcomes().emit(source.getMessageId(), "
     "encoded);", "        execution.withOutcomeSource(\"composite\").outcomes().emit(source.getMessageId(), encoded);",
     BINDINGS),
    # D2, T10: role command results are outcome records
    ("M7", "governed role approval result not emitted", APPROVALS,
     "        outcomes.emit(message.getMessageId(), new RoleCommandResultV1(",
     "        if (false) outcomes.emit(message.getMessageId(), new RoleCommandResultV1(", ASSEMBLY),
    ("M8", "actor registry governance result not emitted", REGISTRY,
     "                    outcomes.emit(message.getMessageId(), new RoleCommandResultV1(\n"
     "                            RoleCommandResultV1.KIND_REGISTRY_GOVERNANCE,",
     "                    if (false) outcomes.emit(message.getMessageId(), new RoleCommandResultV1(\n"
     "                            RoleCommandResultV1.KIND_REGISTRY_GOVERNANCE,",
     ASSEMBLY),
    # D5, D10, I13, T22: one drain per entry, in the transition that ran its cascade, with no claim key
    ("M9", "after-commit entry left in its queue after its cascade", WORKFLOW,
     "                AfterCommitEvents.remove(store, entry);\n", "", DRAIN),
    ("M10", "binding cascade claims its source id again", WORKFLOW,
     "        context.workflowState().put(WORK_KEY, ByteBuffer.allocate(4).putInt(work.derived).array());",
     "        context.claim(HexFormat.of().formatHex(source.getMessageId()), new byte[32]);\n"
     "        context.workflowState().put(WORK_KEY, ByteBuffer.allocate(4).putInt(work.derived).array());",
     DRAIN + " " + BINDINGS),
    # D2: the governance bundle and the domain API read the result as the owning component's outcome record
    ("M11", "governance bundle accepts a result under another source", BUNDLE,
     "                || !component.equals(resultFact.source())\n", "", SDK_BUNDLE),
    ("M12", "governance bundle accepts a result under another message id", BUNDLE,
     "                || !Arrays.equals(resultFact.lookupKey(), result.messageId())\n", "", SDK_BUNDLE),
    ("M13", "command result read under the map source", DOMAIN_API,
     "        return outcome(chain, component, messageId, body -> {",
     "        return outcome(chain, AuthenticatedMapComponent.COMPONENT_ID, messageId, body -> {", API),
    # D2: the governance result binds to the activation command of its mutation
    ("M14", "governance bundle accepts any accepted command for the mutation", BUNDLE,
     "                || !MessageDigest.isEqual(result.commandDigest(), activationDigest(mutation.mutationId()))\n",
     "", SDK_BUNDLE),
    # D2: dry-run reports every binding receipt the block emitted, after-commit ones included
    ("M15", "dry-run reports only receipts keyed by a fixture message", DRY_RUN,
     "            if (!record.source().equals(BindingReceiptV1.OUTCOME_SOURCE)) continue;",
     "            if (!record.source().equals(BindingReceiptV1.OUTCOME_SOURCE) || messages.stream().noneMatch(\n"
     "                    message -> java.util.Arrays.equals(message.getMessageId(), record.lookupKey()))) continue;",
     DRY_RUN_TESTS),
]


if __name__ == "__main__":
    run(MUTATIONS)
