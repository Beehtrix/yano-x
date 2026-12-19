#!/usr/bin/env python3
"""ADR-071 M5: each rule of the asset-payments intents' replay window must be caught by a test when it is removed.

Rules: an intent is refused while its window marker exists, at decision and at admission (I5); the window's span is
max-intent-ttl-ms and TOO_FAR is the intent-TTL refusal (D6); every decided intent, accepted or refused, is recorded
once, and only after its writes commit; the standalone window opens at the block's timestamp and closes once per
block (one bucket, ids sorted); a composite plan carries its own window with the marker as its one consumption; the
buckets and meta are the executor's commit-only keys (ADR-067 D3.6); the retired used/ keys are never written (T10);
and the intent-used view and the domain API's ALREADY_USED answer read the window's marker.

The shared runner (mutation_runner.py) first runs every test selection unmutated, then applies each edit, runs its
tests and restores the file. Only a failing-test result counts as KILLED; it exits nonzero unless every mutation is
killed. Run from the repository root:

    python3 -I qa/adr071/m5-payments-window-mutations.py -PyanoVersion=... [other Gradle flags] > m5-payments-window-mutations.log

The edit must match exactly once, so a refactoring that moves the rule makes the script fail loudly.
The recorded run is m5-payments-window-mutations.log.
"""
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from mutation_runner import run  # noqa: E402

LEDGER = "ledgers/asset-payments/ledger/src/main/java/org/yanoproject/x/assetpayments/ledger/"
MACHINE = LEDGER + "AssetPaymentsStateMachine.java"
KERNEL = LEDGER + "AssetPaymentsKernel.java"
DRIVER = LEDGER + "AssetPaymentsParallelDriver.java"
VIEWS = LEDGER + "PaymentsViewQueries.java"
CONTRACT = ("ledgers/asset-payments/contracts/src/main/java/org/yanoproject/x/assetpayments/contracts/"
            "AssetPaymentsContract.java")

T = ":ledgers:asset-payments:ledger:test --tests "
SWEEP = T + "*AssetPaymentsReplayAndSweepTest"
STATE = T + "*AssetPaymentsStateMachineTest"
KERNEL_TEST = T + "*AssetPaymentsKernelTest"
EXECUTOR = T + "*AssetPaymentsExecutorTest"
DOMAIN_API = T + "*AssetPaymentsDomainApiTest"
CODECS = ":ledgers:asset-payments:contracts:test --tests *PaymentsCodecsTest"

MUTATIONS = [
    ("I5", "the decision ignores an existing window marker", KERNEL,
     "        if (state.get(window.markerKey(intentId.bytes())).isPresent()) {\n"
     "            return Decided.nothing(Disposition.REPLAYED",
     "        if (false && state.get(window.markerKey(intentId.bytes())).isPresent()) {\n"
     "            return Decided.nothing(Disposition.REPLAYED",
     SWEEP),
    ("I5", "admission ignores an existing window marker", KERNEL,
     "            if (store.get(window.markerKey(authorized.intentId().bytes())).isPresent()) {\n"
     "                return AdmissionResult.reject(\"REPLAYED\");",
     "            if (false && store.get(window.markerKey(authorized.intentId().bytes())).isPresent()) {\n"
     "                return AdmissionResult.reject(\"REPLAYED\");",
     SWEEP),
    ("D6", "the window's span is wider than max-intent-ttl-ms", CONTRACT,
     "ReplayWindow.ExpiryDomain.TIME_MS, maxIntentTtlMs);",
     "ReplayWindow.ExpiryDomain.TIME_MS, maxIntentTtlMs + 1);",
     SWEEP),
    ("D6", "a plan-carried window admits a TOO_FAR intent", KERNEL,
     "            case ADMITTED -> { }\n"
     "            case REPLAYED -> {\n"
     "                return Optional.of(Decided.nothing(Disposition.REPLAYED, \"REPLAYED\", Optional.of(authorized)));\n"
     "            }\n"
     "            case EXPIRED, TOO_FAR -> {",
     "            case ADMITTED, TOO_FAR -> { }\n"
     "            case REPLAYED -> {\n"
     "                return Optional.of(Decided.nothing(Disposition.REPLAYED, \"REPLAYED\", Optional.of(authorized)));\n"
     "            }\n"
     "            case EXPIRED -> {",
     KERNEL_TEST),
    ("D6", "a business refusal is not recorded in the window", MACHINE,
     "ReplayWindow.Admission admission = window.insert(recorded.intentId().bytes(), recorded.notAfterMs());",
     "ReplayWindow.Admission admission = recorded.writes().isEmpty() ? ReplayWindow.Admission.ADMITTED\n"
     "                        : window.insert(recorded.intentId().bytes(), recorded.notAfterMs());",
     SWEEP),
    ("D6", "a window refusal at merge is ignored instead of failing the block", MACHINE,
     "                if (admission != ReplayWindow.Admission.ADMITTED) {",
     "                if (false) {",
     SWEEP),
    ("D6", "the standalone window is never closed (no bucket, no sweep)", MACHINE,
     "            window.close(); // ADR-071 D6",
     "            if (false) window.close(); // ADR-071 D6",
     STATE),
    ("D6", "the standalone window closes per intent, not per block", MACHINE,
     "                if (admission != ReplayWindow.Admission.ADMITTED) {",
     "                window.close();\n"
     "                if (admission != ReplayWindow.Admission.ADMITTED) {",
     SWEEP),
    ("D6", "the standalone window opens before the block's timestamp", MACHINE,
     "? intents.window().open(StagedStore.window(state), block.timestamp()) : null;",
     "? intents.window().open(StagedStore.window(state), block.timestamp() - 1) : null;",
     STATE),
    ("D6", "a plan-carried marker is a mutation, not the plan's consumption", KERNEL,
     "(Arrays.equals(write.key(), marker) ? consumptions : mutations).add(write);",
     "(false ? consumptions : mutations).add(write);",
     KERNEL_TEST),
    ("D6", "a plan-carried window is not closed (no bucket, no sweep)", KERNEL,
     "        work.close();\n        byte[] marker = window.markerKey(",
     "        byte[] marker = window.markerKey(",
     KERNEL_TEST),
    ("D3.6", "the window's buckets and meta are not commit-only", DRIVER,
     "    static final List<byte[]> COMMIT_ONLY_PREFIXES = List.of(",
     "    static final List<byte[]> COMMIT_ONLY_PREFIXES = true ? List.of() : List.of(",
     EXECUTOR),
    ("T10", "a merge also writes the retired used/ marker", MACHINE,
     "                ReplayWindow.Admission admission = window.insert(",
     "                state.put((\"ap/used/\" + recorded.intentId().hex()).getBytes(), new byte[] {0});\n"
     "                ReplayWindow.Admission admission = window.insert(",
     SWEEP),
    ("T10", "the intent marker key is not the window's key layout", CONTRACT,
     "        return intentWindow(1).markerKey(intentId.bytes());",
     "        return intentWindow(1).bucketKey(intentId.bytes()[0]);",
     CODECS),
    ("view", "the intent-used view reads another key than the window marker", VIEWS,
     "            case INTENT_USED -> Optional.of(single(state.get(AssetPaymentsContract.intentMarkerKey(",
     "            case INTENT_USED -> Optional.of(single(state.get(AssetPaymentsContract.receiptKey(",
     DOMAIN_API),
    ("view", "the intent-used view answers the marker after it is swept", VIEWS,
     "            case INTENT_USED -> Optional.of(single(state.get(AssetPaymentsContract.intentMarkerKey(\n"
     "                    Hash32.of(request)))));",
     "            case INTENT_USED -> Optional.of(single(state.get(AssetPaymentsContract.intentMarkerKey(\n"
     "                    Hash32.of(request))).or(() -> Optional.of(new byte[] {(byte) 0x81, 0}))));",
     SWEEP),
]

run(MUTATIONS)
