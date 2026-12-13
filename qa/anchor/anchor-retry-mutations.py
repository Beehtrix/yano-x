#!/usr/bin/env python3
"""Script anchor: the next round after a round that ended without a submission.

Each mutation removes or weakens one rule of the retry and must fail ScriptAnchorProfileTest. The shared runner
(mutation_runner.py) first runs the test selection unmutated, then applies each edit, runs the tests and restores the
file. Only a failing-test result counts as KILLED; it exits nonzero unless every mutation is killed. Run from the
repository root:

    python3 -I qa/anchor/anchor-retry-mutations.py -PyanoVersion=... [other Gradle flags]

The edit must match exactly once, so a refactoring that moves a rule makes the script fail loudly.
"""
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from mutation_runner import run  # noqa: E402

SERVICE = "framework/cardano/src/main/java/org/yanoproject/x/framework/cardano/ScriptAnchorService.java"
# The retry tests (names contain "etr") and the v2 time-trigger test, from ScriptAnchorProfileTest.
PROFILE = (":framework:cardano:integrationTest --tests *ScriptAnchorProfileTest.*etr*"
           " --tests *ScriptAnchorProfileTest.v2TimeTrigger*")

MUTATIONS = [
    ("R1", "a failed submit arms no retry", SERVICE,
     "            pendingCosign = null;\n            armRoundRetry();\n            recordFailure(\"assemble/submit\"",
     "            pendingCosign = null;\n            recordFailure(\"assemble/submit\"",
     PROFILE),
    ("R1", "a co-sign round that times out arms no retry", SERVICE,
     "        pendingCosign = null;\n        armRoundRetry(); // cleared if the subset round below submits\n",
     "        pendingCosign = null;\n",
     PROFILE),
    ("R2", "the retry ignores the backoff", SERVICE,
     "boolean dueByRetry = retryAt != 0 && roundClock.getAsLong() >= retryAt;",
     "boolean dueByRetry = retryAt != 0;",
     PROFILE),
    ("R2", "the failure path makes the first-advance rule due again (no backoff)", SERVICE,
     "        retryNotBeforeMs = roundClock.getAsLong() + ROUND_RETRY_BACKOFF_MS;\n",
     "        retryNotBeforeMs = roundClock.getAsLong() + ROUND_RETRY_BACKOFF_MS;\n        lastAnchorAttemptAt = 0L;\n",
     PROFILE),
    ("R3", "a failed round holds back the v2 time trigger", SERVICE,
     "dueByTime = !dueByCount && (lastAnchorAttemptAt == 0 || anchorAgeDue());",
     "dueByTime = !dueByCount && (lastAnchorAttemptAt == 0 || (anchorAgeDue() && retryNotBeforeMs == 0));",
     PROFILE),
    ("R4", "the round records no spent thread output", SERVICE,
     "            roundAnchorInput = outpointKey(built.anchorUtxo());\n",
     "",
     PROFILE),
    ("R4", "the retry survives a moved anchor", SERVICE,
     "if (retryAt != 0 && anchorMovedFrom(retryAnchorInput)) {",
     "if (false) {",
     PROFILE),
    # Defensive steps whose effect the fixture cannot observe, declared survivors listed for coverage: a re-arm or
    # arm that a later failure repeats; the clear on submit, which the moved-anchor drop also performs once the
    # submission confirms; and the body-hash guard, which cannot be triggered without breaking the serializer.
    ("R5", "a submission does not clear the retry", SERVICE,
     "            retryNotBeforeMs = 0L;\n            lastError = null;",
     "            lastError = null;",
     PROFILE),
    ("R5", "a retry that starts no round is not re-armed", SERVICE,
     "            if (dueByRetry) {\n                // Re-arm first, so a retry that starts no round is tried again "
     "only after the backoff.\n                armRoundRetry();\n            }\n",
     "",
     PROFILE),
    ("R5", "a submission not observed in time arms no retry", SERVICE,
     "                    armRoundRetry(); // cleared if the restarted round submits\n",
     "",
     PROFILE),
    ("R5", "a body-hash mismatch arms no retry", SERVICE,
     "                pendingCosign = null;\n                armRoundRetry();\n                lastError = \"Assembled",
     "                pendingCosign = null;\n                lastError = \"Assembled",
     PROFILE),
]

EXPECTED_SURVIVORS = (
    "a submission does not clear the retry",
    "a retry that starts no round is not re-armed",
    "a submission not observed in time arms no retry",
    "a body-hash mismatch arms no retry",
)


if __name__ == "__main__":
    run(MUTATIONS, EXPECTED_SURVIVORS)
